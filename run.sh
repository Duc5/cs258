if [ ! "$JAVA_HOME" == "/etc/alternatives/java_sdk_21_openjdk" ]
then
	echo "We STRONGLY recommend you run this using Java 21. Please run 'module load cs258-java' then run this script again"
	exit -1
fi

resetAndLoadData_FKCheck(){
	resetAndLoadData $1
	checkFKs && (
	echo "Some foreign key constraints failed. Press [Enter] to continue"
	read
	)
	echo "Reloading without checking foreign keys"
	resetAndLoadData $1
}

resetAndLoadData(){
	echo "DROP DATABASE cwk; CREATE DATABASE cwk;" | /modules/cs258/bin/psql postgres
	echo "Resetting cwk schema with schema.sql"
	/modules/cs258/bin/psql -d cwk -q -v ON_ERROR_STOP=1 < schema.sql || exit 1
	echo "Resetting cwk schema with reset-data.sql"
	/modules/cs258/bin/psql -d cwk -q < reset-data.sql  || exit 1
	echo "Inserting test data from $1"
	cat <(echo "SET session_replication_role = 'replica';") $1 <(echo "SET session_replication_role = 'origin';") | /modules/cs258/bin/psql -d cwk -q 
}

checkFKs(){

	echo "SELECT 'FKEY',conrelid::regclass, conname, pg_get_constraintdef(oid) FROM pg_constraint WHERE contype = 'f';" | /modules/cs258/bin/psql -At -F '|' cwk | grep FKEY |
while IFS='|' read fkey table constraint definition
do
    echo "Checking $constraint on $table"

    /modules/cs258/bin/psql cwk 2>&1 <<EOF
ALTER TABLE $table DROP CONSTRAINT $constraint;
ALTER TABLE $table ADD CONSTRAINT $constraint $definition;
EOF
done | tee | grep violates
VIOLATES_RES=$?
return $VIOLATES_RES
}

if [ $# -eq 0 ]
then 
    mvn -e -q compile exec:java@gig
else
    if [ $1 == "reset" ]
    then
        D=$(date +"%Y%m%d-%H%M%S")
	if [ "$2" == "-f" ]
	then
		resetAndLoadData_FKCheck $3
	else
		#If a number was provided, generate data (based on the provided seed number)
		if [ "$2" == "-r" ]
		then
			test -d tmp || mkdir tmp
			echo "Generating test data based on seed $3"
   		     	mvn -e -q compile exec:java@test -Dexec.args="reset $3" > tmp/testData-$D-$3.sql
			resetAndLoadData_FKCheck tmp/testData-$D-$3.sql
		fi

	fi
    elif [ $1 == "test" ]
    then
        mvn -e -q compile exec:java@test -Dexec.args="test $2"
    fi
fi
